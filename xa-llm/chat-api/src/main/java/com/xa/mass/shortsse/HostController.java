package com.xa.mass.shortsse;

import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.api.v1.contract.task.TaskItemResultResponse;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcCallService;
import com.xa.mass.server.worker.resource.ServiceWorkers;
import com.xa.mass.worker.javase.HostManagement;
import com.xa.mass.worker.javase.HostManagement.Reply;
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
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import static com.xa.mass.worker.javase.HostManagement.GROUP;

/** Only the service chooses a Task, event and selector. No raw configuration or credentials in RPC. */
@RestController
@Tag(name = ApiTags.TASKS)
@RequestMapping("/api/v1/llm/supply/hosts")
public final class HostController {
    private final ChatChannel channel;
    private final ServiceWorkers workers;
    private final TaskRpcCallService calls;
    private final ObjectMapper mapper;

    HostController(ChatChannel channel, ServiceWorkers workers, TaskRpcCallService calls, ObjectMapper mapper) {
        this.channel = channel;
        this.workers = workers;
        this.calls = calls;
        this.mapper = mapper;
    }

    public record Manager(String workerId, String providerUserId, String hostKey) {}
    public record Managers(boolean enabled, boolean truncated, int unreadable, List<Manager> managers,
                           Map<String, String> scheduling) {}
    public record RemoteObservation(String workerId, String providerUserId, String hostKey, String operation,
                                    Integer offset, String providerId, String bootId, Long expectedRevision) {}
    public record RemoteChange(String workerId, String providerUserId, String hostKey, String operation,
                               String providerId, String bootId, long expectedRevision, String operationId,
                               Map<String,List<String>> modelsByProtocol, Integer maxParallel) {}

    @GetMapping
    @Capability("projects.manage")
    @Operation(summary = "Discover registered remote Host managers. Registration does not prove reachability.")
    public Managers list(@Parameter(hidden = true) TaskCaller caller, HttpServletRequest request,
                         HttpServletResponse response, @RequestParam(required = false) String workerId) {
        SupplyController.authorize(caller, request, response);
        if (channel.management == null) return new Managers(false, false, 0, List.of(), Map.of());
        if (workerId != null) HostManagement.uuid(workerId);
        var sample = workers.observe(GROUP, workerId);
        var managers = sample.entries().stream().map(this::manager).filter(Objects::nonNull)
                .sorted(Comparator.comparing(Manager::hostKey).thenComparing(Manager::workerId)).toList();
        var scheduling = new LinkedHashMap<String, String>();
        // Only service managers in the Project's reserved management group belong in this view.
        sample.entries().stream().filter(e -> manager(e) != null)
                .forEach(e -> scheduling.put(e.workerId(), e.scheduling()));
        return new Managers(true, sample.sampled() >= 1000, sample.sampled() - managers.size(), managers, scheduling);
    }

    private Manager manager(ServiceWorkers.Entry entry) {
        if (!"1".equals(entry.facts().get("llm.hostManagementVersion"))
                || !(entry.facts().get("llm.hostKey") instanceof String host)
                || !InstanceCooldownController.Instance.valid(host, "manager")) return null;
        return new Manager(entry.workerId(), entry.user(), host);
    }

    @PostMapping(value = "/observe", consumes = "application/json")
    @Capability("projects.manage")
    @Operation(summary = "Read one live DESCRIBE page or OBSERVE one instance via targeted Task RPC",
            requestBody = @RequestBody(required = true, content = @Content(schema = @Schema(implementation = RemoteObservation.class))))
    public Reply observe(@Parameter(hidden = true) TaskCaller caller, HttpServletRequest request, HttpServletResponse response) {
        SupplyController.authorize(caller, request, response);
        return invoke(request, false);
    }

    @PostMapping(value = "/instances", consumes = "application/json")
    @Capability("projects.manage")
    @Operation(summary = "DISABLE, RESIZE or CONFIGURE a drained instance, then ENABLE. Select protocol and model pairs within the adopted route. Read back uncertain results.",
            requestBody = @RequestBody(required = true, content = @Content(schema = @Schema(implementation = RemoteChange.class))))
    public Reply change(@Parameter(hidden = true) TaskCaller caller, HttpServletRequest request, HttpServletResponse response) {
        SupplyController.authorize(caller, request, response);
        return invoke(request, true);
    }

    private Reply invoke(HttpServletRequest request, boolean write) {
        if (channel.management == null) throw new Failure(404, "management_disabled");
        Map<String, Object> command;
        String worker;
        Object owner;
        try {
            command = new LinkedHashMap<>(SupplyController.input(request));
            worker = HostManagement.uuid(command.remove("workerId")).toString();
            owner = command.remove("providerUserId");
            HostManagement.validate(command, write);
            if ("CONFIGURE".equals(command.get("operation")) && !command.containsKey("modelsByProtocol"))
                throw new Failure(409, "immutable_instance");
        } catch (IOException | IllegalArgumentException invalid) { throw new Failure(400, "invalid_request"); }
        var entries = workers.observe(GROUP, worker).entries();
        if (entries.size() != 1 || !(command.get("hostKey") instanceof String host)
                || !new Manager(worker, entries.getFirst().user(), host).equals(manager(entries.getFirst()))
                || !entries.getFirst().user().equals(owner)
                || !workers.matchesClient(GROUP, entries.getFirst(), "manager/" + host))
            throw new Failure(409, "identity_changed");

        command.put("schemaVersion", 1L);
        var item = new TaskItemRequest(UUID.randomUUID().toString(), HostManagement.EVENT,
                command, null, 10000L, new WorkerQuery("workerId", worker));
        var result = new CompletableFuture<TaskItemResultResponse>();
        var handle = new AtomicReference<TaskRpcCallService.Observation>();
        try (var use = channel.management.acquire()) {
            try {
                calls.submitObservedItem(channel.service, ChatChannel.PROJECT, use.taskId(), item,
                        handle::set, result::complete);
                String json = result.get(15, TimeUnit.SECONDS).opaqueResultPayload();
                if (json == null || json.getBytes(StandardCharsets.UTF_8).length > HostManagement.LIMIT)
                    throw new Failure(503, "unconfirmed");
                Reply reply = mapper.readValue(json, Reply.class);
                if (reply.schemaVersion() != 1 || !host.equals(reply.hostKey()) || reply.revision() < 1
                        || reply.apiProviders() == null || reply.providers() == null
                        || !reply.bootId().equals(HostManagement.uuid(reply.bootId()).toString()))
                    throw new Failure(503, "unconfirmed");
                if (reply.error() != null) {
                    String reason = switch (reply.error()) {
                        case "file_read_only", "inline_credentials", "custom_identity", "inline_provider",
                             "implicit_auth", "identity_changed", "revision_conflict", "operation_conflict",
                             "unknown_instance", "source_changed", "draining", "disable_first", "already_enabled",
                             "already_disabled", "invalid_configuration", "page_too_large", "save_failed" -> reply.error();
                        default -> "unconfirmed";
                    };
                    throw new Failure(reason.equals("unconfirmed") ? 503 : 409, reason);
                }
                if (command.containsKey("bootId") && !reply.bootId().equals(command.get("bootId"))
                        || write && !command.get("operationId").equals(reply.lastOperationId()))
                    throw new Failure(503, "unconfirmed");
                return reply;
            } finally {
                if (handle.get() != null) handle.get().close();
            }
        } catch (Failure failure) { throw failure; }
        catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new Failure(503, "unconfirmed");
        }
    }

    @ExceptionHandler({Failure.class, IllegalArgumentException.class})
    ResponseEntity<SupplyController.SupplyError> failure(RuntimeException error) {
        Failure f = error instanceof Failure failure ? failure : new Failure(400, "invalid_request");
        return ResponseEntity.status(f.status).header("Cache-Control", "no-store")
                .body(new SupplyController.SupplyError(f.reason));
    }
}
