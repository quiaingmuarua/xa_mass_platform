package com.xa.mass.server.task.call;

import com.xa.mass.kernel.score.TaskItemScoreBandCore;
import com.xa.mass.kernel.score.TaskScoreBandCore;
import com.xa.mass.kernel.score.TaskScoreBandCore.TaskScoreBand;
import com.xa.mass.kernel.score.TaskScoreBandCore.TaskScoreTransitionStatus;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.task.TaskRuntime.TaskDataPhase;
import com.xa.mass.server.api.v1.contract.task.TaskRpcPrepareRequest;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.operation.OperationGuard;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.call.TaskRpcPreparationService.ServicePlan;
import com.xa.mass.server.task.directory.TaskAttribution;
import com.xa.mass.server.task.directory.TaskDirectory;
import com.xa.mass.server.task.directory.TaskRpcChannelRegistry;
import com.xa.mass.server.task.directory.TaskRpcChannelRegistry.Phase;
import com.xa.mass.server.task.directory.TaskRpcChannelRegistry.ServiceSlot;
import com.xa.mass.server.task.retention.TaskRetentionProperties;
import com.xa.mass.server.task.retention.TaskRetentionService;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.springframework.stereotype.Service;

/** Single active Runtime. Only a bound Project service can retire its previous physical Task. */
@Service
public final class ServiceTaskRotation {
    private static final System.Logger LOG = System.getLogger(ServiceTaskRotation.class.getName());
    private final TaskRpcPreparationService preparation;
    private final TaskRpcChannelRegistry registry;
    private final TaskDirectory directory;
    private final TaskResourceCatalog catalog;
    private final TaskScoreBandCore scores;
    private final TaskItemScoreBandCore items;
    private final TaskRuntime runtime;
    private final TaskCallSubmissionService submissions;
    private final TaskRetentionService retention;
    private final OperationGuard operations;
    private final long grace;
    private record Binding(String project, String group) {}
    private final ConcurrentHashMap<Binding, Channel> services = new ConcurrentHashMap<>();

    public ServiceTaskRotation(TaskRpcPreparationService preparation, TaskRpcChannelRegistry registry,
            TaskDirectory directory, TaskResourceCatalog catalog, TaskScoreBandCore scores, TaskItemScoreBandCore items,
            TaskRuntime runtime, TaskCallSubmissionService submissions, TaskRetentionService retention,
            OperationGuard operations, TaskRetentionProperties properties) {
        this.preparation = preparation;
        this.registry = registry;
        this.directory = directory;
        this.catalog = catalog;
        this.scores = scores;
        this.items = items;
        this.runtime = runtime;
        this.submissions = submissions;
        this.retention = retention;
        this.operations = operations;
        grace = properties.grace().toMillis();
    }

    /** The original service keeps its durable key. Additional groups have independent registrations. */
    public Channel bind(TaskCaller caller, String logical, TaskRpcPrepareRequest request, boolean enabled, Duration period) {
        return bind(caller, logical, request, enabled, period, false);
    }

    public Channel bindGroup(TaskCaller caller, String logical, TaskRpcPrepareRequest request, boolean enabled, Duration period) {
        return bind(caller, logical, request, enabled, period, true);
    }

    private synchronized Channel bind(TaskCaller caller, String logical, TaskRpcPrepareRequest request,
                                      boolean enabled, Duration period, boolean grouped) {
        if (!caller.isService()) throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED,
                "taskRpc.bind", "Project service required", null);
        caller.requireProject(request.projectId());
        if (period.toMillis() < 60_000 || enabled && period.toMillis() <= grace)
            throw new IllegalArgumentException("Task rotation interval must be at least 1m and exceed retention grace");
        Math.addExact(System.currentTimeMillis(), period.toMillis());
        var channel = new Channel(caller, logical, request, enabled, period.toMillis(), System::currentTimeMillis, grouped);
        if (services.values().stream().anyMatch(existing -> existing.project.equals(channel.project)
                && (!grouped && !existing.grouped || existing.logical.equals(logical)))
                || services.putIfAbsent(new Binding(request.projectId(), request.workerGroupId()), channel) != null)
            throw new IllegalStateException("Project service already bound");
        return channel;
    }

    private static final class Seat {
        final String id;
        final long created;
        int uses;
        Seat(String id, long created) { this.id = id; this.created = created; }
    }

    public interface Use extends AutoCloseable {
        String taskId();
        @Override void close();
    }

    public record Lifecycle(boolean enabled, long intervalMillis, String channelId, String state,
                            String currentTaskId, Long createdAt, Long nextRotationAt, int currentUses,
                            String otherTaskId, int otherUses, Long closedAt, Long purgeAt,
                            Long switchedAt, Long drainedAt, Long purgedAt, long observedAt) {}

    private static ServerException blocked() {
        return new ServerException(ServerErrorCode.TASK_CALL_REGISTRATION_CONFLICT,
                "taskRpc.rotate", "Unconfirmed service Task identity", null);
    }

    public final class Channel {
        private final TaskCaller caller;
        private final String project, logical;
        private final TaskRpcPrepareRequest request;
        private final boolean enabled;
        private final long interval;
        private final LongSupplier clock;
        // maintenance serializes cold provisioning and rotation. admission never spans I/O.
        private final Object maintenance = new Object(), admission = new Object();
        private final boolean grouped;
        private ServicePlan plan;
        private ServiceSlot slot;
        private Seat current, other;
        private boolean uncertain;
        private String state;
        private boolean idleChecked;
        private Long switchedAt, drainedAt, purgedAt, closedAt;
        private long observedAt;

        Channel(TaskCaller caller, String logical, TaskRpcPrepareRequest request, boolean enabled, long interval,
                LongSupplier clock) {
            this(caller, logical, request, enabled, interval, clock, false);
        }

        Channel(TaskCaller caller, String logical, TaskRpcPrepareRequest request, boolean enabled, long interval,
                LongSupplier clock, boolean grouped) {
            this.grouped = grouped;
            this.caller = caller;
            this.logical = logical;
            this.request = request;
            this.project = request.projectId();
            this.enabled = enabled;
            this.interval = interval;
            this.clock = clock;
            state = enabled ? "NOT_CREATED" : "DISABLED";
            observedAt = clock.getAsLong();
        }

        public Use acquire() {
            synchronized (admission) {
                if (uncertain) throw blocked();
                if (current != null) return retain(current);
            }
            synchronized (maintenance) {
                synchronized (admission) {
                    if (uncertain) throw blocked();
                    if (current != null) return retain(current);
                }
                try {
                    recover(true);
                } catch (RuntimeException failure) {
                    status("UNAVAILABLE", failure);
                    throw new ServerException(ServerErrorCode.TASK_CALL_REGISTRATION_UNAVAILABLE,
                            "taskRpc.acquire", "Service Task unavailable", failure);
                }
                synchronized (admission) {
                    if (uncertain || current == null) throw blocked();
                    return retain(current);
                }
            }
        }

        private Use retain(Seat seat) {
            seat.uses++;
            return new Use() {
                private boolean held = true;
                public String taskId() { return seat.id; }
                public void close() {
                    synchronized (admission) {
                        if (held) { held = false; seat.uses--; }
                    }
                }
            };
        }

        public Lifecycle observe() {
            synchronized (admission) {
                return new Lifecycle(enabled, interval, logical, state, current == null ? null : current.id,
                        current == null ? null : current.created, current == null || !enabled ? null : due(current),
                        current == null ? 0 : current.uses, other == null ? null : other.id,
                        other == null ? 0 : other.uses, closedAt, closedAt == null ? null : Math.addExact(closedAt, grace),
                        switchedAt, drainedAt, purgedAt, observedAt);
            }
        }

        private long due(Seat seat) { return Math.addExact(seat.created, interval); }

        private void status(String next) { status(next, null); }

        private void status(String next, RuntimeException failure) {
            boolean changed;
            synchronized (admission) {
                observedAt = clock.getAsLong();
                changed = !state.equals(next);
                state = next;
            }
            if (changed) LOG.log(failure == null ? System.Logger.Level.INFO : System.Logger.Level.WARNING,
                    "operation=taskRpc.rotate channel={0} state={1} current={2} other={3} cause={4}",
                    logical, next, current == null ? "-" : current.id, other == null ? "-" : other.id,
                    failure instanceof ServerException server ? server.errorCode().name()
                            : failure == null ? "-" : failure.getClass().getSimpleName());
        }

        private ServiceSlot read() {
            var saved = registry.readService(project, plan.registration());
            if (saved != null && (!saved.fingerprint().equals(plan.fingerprint())
                    || !valid(saved.current()) || !valid(saved.other()))) {
                synchronized (admission) { uncertain = true; }
                throw blocked();
            }
            return saved;
        }

        private boolean valid(String id) {
            return id.isEmpty() || id.equals(logical) || id.matches("rpc-[a-f0-9]{32}");
        }

        private void publish(ServiceSlot next) {
            try {
                registry.publishService(project, plan.registration(), slot, next);
                slot = next;
            } catch (RuntimeException failure) {
                // Reconcile lost replies by exact comparison. Never mint a replacement on uncertainty.
                synchronized (admission) { uncertain = true; }
                var observed = read();
                if (!next.equals(observed)) {
                    // A failed reservation never transfers intake. A failed switch can be ambiguous.
                    if (Objects.equals(slot, observed) && next.phase() == Phase.PREPARING) {
                        synchronized (admission) { uncertain = false; }
                    }
                    throw failure;
                }
                slot = next;
            }
        }

        private Seat serving(String id) {
            var task = catalog.loadTaskAllocationDescriptors(List.of(id)).get(id);
            if (task == null) throw blocked();
            plan.verify(id, task);
            var score = scores.getScoreStates(List.of(id)).get(id);
            var data = runtime.loadTaskDataStates(List.of(id)).get(id);
            if (score == null || score.band() != TaskScoreBand.RUNNING_VISIBLE
                    || Objects.equals(score.timeMillis(), TaskScoreBandCore.PAUSE_TIME_MILLIS)
                    || data == null || data.phase() != TaskDataPhase.OPEN || !directory.contains(project, id))
                throw blocked();
            return new Seat(id, TaskAttribution.require(task.metadata()).createdAtMillis());
        }

        private void install(Seat active, Seat second) {
            synchronized (admission) {
                if (current != null && !current.id.equals(active.id)) {
                    if (second == null || !current.id.equals(second.id)) throw blocked();
                    second = current;
                    switchedAt = clock.getAsLong();
                    drainedAt = closedAt = purgedAt = null;
                } else if (current != null) active = current;
                if (other != null && other.uses != 0 && (second == null || !other.id.equals(second.id))) throw blocked();
                if (other != null && second != null && other.id.equals(second.id)) second = other;
                current = active;
                other = second;
                uncertain = false;
            }
        }

        private void recover(boolean demand) {
            if (plan == null) plan = preparation.servicePlan(caller, logical, request, grouped);
            var saved = read();
            if (saved == null && slot != null) throw blocked();
            slot = saved;
            if (slot == null) {
                if (!enabled && !demand) return;
                var task = catalog.loadTaskAllocationDescriptors(List.of(logical)).get(logical);
                if (task != null) plan.verify(logical, task);
                if (enabled && task == null) {
                    if (directory.contains(project, logical) || scores.getScoreStates(List.of(logical)).get(logical) != null)
                        throw blocked();
                    if (!demand) {
                        // An unconfirmed first reservation may have failed before Redis applied it.
                        // No physical work starts until a new reservation wins the absent-slot CAS.
                        synchronized (admission) { uncertain = false; }
                        idleChecked = true;
                        status("NOT_CREATED");
                        return;
                    }
                    reserve("");
                } else {
                    preparation.prepareServiceChannel(caller, project, logical, plan.request());
                    var legacy = serving(logical);
                    if (enabled) publish(new ServiceSlot(plan.fingerprint(), 1, logical, "", Phase.SINGLE));
                    install(legacy, null);
                    status(enabled ? "SERVING" : "DISABLED");
                    return;
                }
            }
            if (slot.current().isEmpty()) {
                prepare();
            } else {
                var active = serving(slot.current());
                install(active, slot.other().isEmpty() ? null : new Seat(slot.other(), 0));
                status(switch (slot.phase()) {
                    case SINGLE -> enabled ? "SERVING" : "DISABLED";
                    case PREPARING -> "PREPARING";
                    case RETIRING -> "DRAINING";
                });
            }
        }

        private void reserve(String from) {
            String id = "rpc-" + UUID.randomUUID().toString().replace("-", "");
            publish(new ServiceSlot(plan.fingerprint(), slot == null ? 1 : Math.incrementExact(slot.revision()),
                    from, id, Phase.PREPARING));
            synchronized (admission) { other = new Seat(id, 0); uncertain = false; }
            status("PREPARING");
        }

        private void prepare() {
            preparation.prepareReserved(plan, slot);
            Seat next = serving(slot.other());
            if (slot.current().isEmpty()) {
                publish(slot.next(next.id, "", Phase.SINGLE));
                install(next, null);
                status(enabled ? "SERVING" : "DISABLED");
            } else {
                Seat prior = serving(slot.current());
                boolean switchNow = enabled;
                publish(slot.next(switchNow ? next.id : prior.id, switchNow ? prior.id : next.id, Phase.RETIRING));
                install(switchNow ? next : prior, switchNow ? prior : next);
                status("DRAINING");
            }
        }

        /** One bounded step. False means the application's maintenance timer may stop. */
        public boolean maintain() {
            synchronized (maintenance) {
                try {
                    // A cold, empty service cannot grow state until its first local admission.
                    if (current == null && idleChecked && !uncertain && slot == null) return true;
                    if (current == null || uncertain) recover(false);
                    if (current == null) return enabled;
                    if (slot == null) return false;
                    long now = clock.getAsLong();
                    if (now < current.created) throw blocked();
                    if (slot.phase() == Phase.SINGLE && enabled && now < due(current)) {
                        status("SERVING");
                        return true;
                    }
                    if (!slot.equals(read())) {
                        synchronized (admission) { uncertain = true; }
                        throw blocked();
                    }
                    if (slot.phase() == Phase.RETIRING) {
                        operations.taskMutation(slot.other(), () -> { retire(now); return null; });
                    } else if (slot.phase() == Phase.PREPARING) {
                        prepare();
                    } else if (enabled) {
                        serving(current.id);
                        var counts = items.observeItemScoreCounts(List.of(current.id)).get(current.id);
                        if (counts == null) throw blocked();
                        if (counts.total() > 0) {
                            reserve(current.id);
                            prepare();
                        } else status("SERVING");
                    } else status("DISABLED");
                    return enabled || slot.phase() != Phase.SINGLE;
                } catch (RuntimeException failure) {
                    status(uncertain || current == null ? "UNAVAILABLE" : "BLOCKED", failure);
                    return true;
                }
            }
        }

        private void retire(long now) {
            String id = slot.other();
            if (id.equals(current.id) || other == null || !other.id.equals(id)) throw blocked();
            String waiting = enabled && now >= due(current) ? "DEFERRED" : "DRAINING";
            if (observe().otherUses() != 0) { status(waiting); return; }
            var one = List.of(id);
            var task = catalog.loadTaskAllocationDescriptors(one).get(id);
            var score = scores.getScoreStates(one).get(id);
            if (task == null && score == null) {
                releaseRetired(id, now);
                return;
            }
            if (task == null || score == null) throw blocked();
            plan.verify(id, task);
            if (score.band() != TaskScoreBand.TERMINAL) {
                if (Objects.equals(score.timeMillis(), TaskScoreBandCore.PAUSE_TIME_MILLIS)) throw blocked();
                if (!score.isIdleParked() || !Boolean.FALSE.equals(items.hasActiveItems(one).get(id))) {
                    status(waiting);
                    return;
                }
                if (!slot.equals(read())) throw blocked();
                var result = scores.retireParkedRpc(id, score.score());
                if (result.status() != TaskScoreTransitionStatus.TRANSITIONED) { status(waiting); return; }
                submissions.evictDescriptor(id);
                synchronized (admission) { drainedAt = now; }
                score = scores.getScoreStates(one).get(id);
            }
            if (score == null || score.terminatedAtMillis() == null) throw blocked();
            synchronized (admission) { closedAt = score.terminatedAtMillis(); }
            var data = runtime.loadTaskDataStates(one).get(id);
            if (data == null) throw blocked();
            if (data.phase() != TaskDataPhase.PURGING && now < Math.addExact(closedAt, grace)) {
                status(waiting.equals("DEFERRED") ? waiting : "WAITING_FOR_PURGE");
                return;
            }
            status("PURGING");
            retention.maintain(id, now);
            if (catalog.loadTaskAllocationDescriptors(one).get(id) == null && scores.getScoreStates(one).get(id) == null)
                releaseRetired(id, clock.getAsLong());
        }

        private void releaseRetired(String id, long now) {
            if (directory.contains(project, id)) throw blocked();
            submissions.evictDescriptor(id);
            publish(slot.next(current.id, "", Phase.SINGLE));
            synchronized (admission) {
                purgedAt = now;
                other = null;
                uncertain = false;
            }
            status(enabled ? "SERVING" : "DISABLED");
        }
    }
}
