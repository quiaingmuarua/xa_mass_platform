package com.xa.mass.server.delivery.adapter.builtin;

import static com.xa.mass.server.worker.endpoint.WorkerEndpointDirectory.BUILT_IN;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.RegistrationStatus;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerRegistrationResult;
import com.xa.mass.server.delivery.application.WorkerDeliveryService;
import com.xa.mass.server.delivery.application.WorkerDeliveryService.WorkerResultAppendCounts;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.worker.endpoint.WorkerEndpointDirectory;
import com.xa.mass.server.worker.endpoint.WorkerTransportType;
import com.xa.mass.server.worker.identity.WorkerIdentityService;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.execution.WorkerOutcomeReporter;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension.Dispatch;
import com.xa.mass.workerdelivery.adapter.application.WorkerDeliveryAdapterState;
import com.xa.mass.workerdelivery.json.Jsons;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BuiltInWorkerDeliveryAdapterTest {
    private static final String GROUP = "workers";
    private static final String EVENT = "extension.worker.text";
    private final WorkerIdentityService identities = mock(WorkerIdentityService.class);
    private final WorkerResourceCatalog catalog = mock(WorkerResourceCatalog.class);
    private final WorkerDeliveryService delivery = mock(WorkerDeliveryService.class);
    private final Queue<Map<String,DeliveryCommand>> commands = new ConcurrentLinkedQueue<>();
    private final BlockingQueue<DeliveryReport> reports = new LinkedBlockingQueue<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger ready = new AtomicInteger();
    private final AtomicInteger offline = new AtomicInteger();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private String endpoint = BUILT_IN;

    BuiltInWorkerDeliveryAdapterTest() {
        when(identities.registerAll(eq(GROUP), anyList())).thenAnswer(invocation -> {
            List<String> keys = invocation.getArgument(1);
            assertThat(keys).hasSizeBetween(1, 100);
            return keys.stream().map(key -> "w" + key.substring(key.lastIndexOf(':') + 1)).toList();
        });
        when(catalog.registerWorkers(eq(GROUP), anyList(), eq(BUILT_IN))).thenAnswer(invocation -> {
            Map<String, WorkerRegistrationResult> bindings = new HashMap<>();
            for (String id : invocation.<List<String>>getArgument(1))
                bindings.put(id, new WorkerRegistrationResult(RegistrationStatus.NOOP, endpoint, null));
            return bindings;
        });
        when(catalog.getWorkerGroupDescriptors(List.of(GROUP))).thenReturn(Map.of(GROUP,
                new WorkerGroupDescriptor(GROUP, Map.of(), Set.of(EVENT))));
        when(delivery.consumeBuiltInCommands()).thenAnswer(invocation -> {
            var batch = commands.poll();
            return batch == null ? Map.of() : batch;
        });
        when(delivery.appendBuiltInReports(anyList())).thenAnswer(invocation -> {
            List<DeliveryReport> batch = invocation.getArgument(0);
            assertThat(batch).hasSizeBetween(1, 100);
            for (var report : batch) {
                if (report.messageType().equals(ADAPTER_WORKER_CONNECTION_CHANGED)) {
                    if (Jsons.parseObject(report.payload()).get("state").equals("CONNECTED")) ready.incrementAndGet();
                    else offline.incrementAndGet();
                } else if (report.dst() != SYSTEM) reports.add(report);
            }
            return new WorkerResultAppendCounts(batch.size(), 0);
        });
    }

    private BuiltInWorkers workers(int n) {
        return BuiltInWorkers.of("shared", GROUP, n, i -> Map.of("ordinal", Integer.toString(i)),
                WorkerEventDefinition.extension("text", WorkerEventParameterResolvers.string(), value -> {
                    calls.incrementAndGet();
                    if (value.equals("fail")) throw new IllegalArgumentException("secret");
                    if (value.equals("wait")) {
                        entered.countDown();
                        release.await(5, TimeUnit.SECONDS);
                    }
                    return value;
                }));
    }

    private BuiltInWorkerDeliveryAdapter adapter(BuiltInWorkers... declarations) {
        return new BuiltInWorkerDeliveryAdapter(List.of(declarations), identities, catalog, delivery, null, null);
    }

    private static DeliveryCommand command(String payload) {
        return DeliveryCommand.create(TASK, WORKER, EVENT, System.currentTimeMillis()+10000, payload, "forward-" + payload);
    }

    @ParameterizedTest @ValueSource(ints = {1,16,200})
    void oneReaderAndOneDefinitionAcrossReplicas(int count) throws Exception {
        var declaration = workers(count);
        var adapter = adapter(declaration);
        try (adapter) {
            adapter.start();
            assertThat(ready.get()).isEqualTo(count);
            long readers = Thread.getAllStackTraces().keySet().stream().filter(t -> "built-in-commands".equals(t.getName())).count();
            assertThat(readers).isOne();
            assertThat(calls.get()).isZero();
            var batch = new LinkedHashMap<String,DeliveryCommand>();
            for (int i=1; i<=count; i++) {
                batch.put("w"+i,command("request-"+i));
                if (batch.size()==100 || i==count) {
                    commands.add(Map.copyOf(batch));
                    batch.clear();
                }
            }
            var seen = new HashSet<String>();
            for (int i=0; i<count; i++) {
                var report = reports.poll(5,TimeUnit.SECONDS);
                assertThat(report).isNotNull();
                assertThat(report.messageType()).isEqualTo(WORKER_COMMAND_SUCCEEDED);
                assertThat(report.payload()).isEqualTo("request-"+report.sourceId().substring(1));
                assertThat(report.forward()).isEqualTo("forward-"+report.payload());
                seen.add(report.sourceId());
            }
            assertThat(seen).hasSize(count);
            assertThat(calls.get()).isEqualTo(count);
            System.out.printf("replicas=%d sharedHandlers=1 readers=%d calls=%d%n",count,readers,calls.get());
        }
        adapter.close();
        assertThat(adapter.state()).isEqualTo(WorkerDeliveryAdapterState.CLOSED);
        assertThat(offline.get()).isEqualTo(count);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void onlyNonPrivatePassUsesOrdinaryUnknownEventFailure(boolean privateDelivery) throws Exception {
        var stream = WorkerStreamDefinition.extension("chunks", value -> value, (value, execution) -> calls.incrementAndGet());
        var declaration = BuiltInWorkers.streaming("shared", GROUP, 1, i -> Map.of(), stream);
        var definition = new TaskRpcStreamService.Definition(stream.eventName(), GROUP, privateDelivery, 1,
                Duration.ofSeconds(5), null);
        when(catalog.getWorkerGroupDescriptors(List.of(GROUP))).thenReturn(Map.of(GROUP,
                new WorkerGroupDescriptor(GROUP, Map.of(), Set.of(EVENT, stream.eventName()))));
        var routes = mock(VerifiedRouteExtension.class);
        var dispatched = new CountDownLatch(3);
        when(routes.deliver(any(), any())).thenAnswer(invocation -> {
            DeliveryCommand cmd = invocation.getArgument(1);
            dispatched.countDown();
            return cmd.messageType().equals(EVENT) ? Dispatch.PASS
                    : cmd.forward().equals("sent") ? Dispatch.SENT : Dispatch.REJECTED;
        });
        var ordinary = command("ordinary");
        try (var adapter = new BuiltInWorkerDeliveryAdapter(List.of(declaration), identities, catalog, delivery,
                definition, routes)) {
            adapter.start();
            for (String forward : List.of("sent", "rejected")) {
                commands.add(Map.of("w1", DeliveryCommand.create(TASK, WORKER, stream.eventName(),
                        System.currentTimeMillis() + 10000, "{}", forward)));
            }
            commands.add(Map.of("w1", ordinary));
            assertThat(dispatched.await(5, TimeUnit.SECONDS)).isTrue();
            if (!privateDelivery) {
                var failure = reports.poll(2, TimeUnit.SECONDS);
                assertThat(failure).isNotNull();
                assertThat(failure.messageType()).isEqualTo(WORKER_COMMAND_FAILED);
                assertThat(failure.diagnosticCode()).isEqualTo("3302");
                assertThat(failure.sourceId()).isEqualTo("w1");
                assertThat(failure.forward()).isEqualTo(ordinary.forward());
            }
        }
        assertThat(reports).isEmpty();
        assertThat(calls.get()).isZero();
    }

    @Test void retainedObservationFollowsTheOriginalTaskAndCannotMoveToTheNextRun() throws Exception {
        var retained = new AtomicReference<WorkerOutcomeReporter>();
        var declaration = BuiltInWorkers.of("shared", GROUP, 1, i -> Map.of(),
                WorkerEventDefinition.extension("text", WorkerEventParameterResolvers.string(),
                        (input, reporter) -> { retained.set(reporter); return "sent"; }));
        try (var adapter = adapter(declaration)) {
            adapter.start();
            commands.add(Map.of("w1", command("original")));
            assertThat(reports.poll(5, TimeUnit.SECONDS).messageType()).isEqualTo("platform.worker.command.succeeded");
            var first = retained.get();
            commands.add(Map.of("w1", command("later")));
            assertThat(reports.poll(5, TimeUnit.SECONDS).forward()).isEqualTo("forward-later");
            assertThat(first.report(5, 10, null)).isFalse();
            assertThat(first.report(9, 0, null)).isFalse();
            assertThat(first.report(9, 10, " ")).isFalse();
            assertThat(first.report(9, 10, "界".repeat(333_334))).isFalse();
            assertThat(first.report(9, 10, "ok")).isTrue();
            var observed = reports.poll(5, TimeUnit.SECONDS);
            assertThat(observed.messageType()).isEqualTo("platform.worker.task-outcome.observed");
            assertThat(observed.sourceId()).isEqualTo("w1");
            assertThat(observed.forward()).isEqualTo("forward-original");
            assertThat(Jsons.parseObject(observed.payload())).isEqualTo(
                    Map.of("tag", 9L, "observedAtMillis", 10L, "opaqueResultPayload", "ok"));
        }
        try (var next = adapter(workers(1))) {
            next.start();
            assertThat(retained.get().report(6, 11, null)).isFalse();
            assertThat(reports).isEmpty();
        }
    }

    @Test void malformedKernelProbeNeverInventsStatesOrOpensServerControls() throws Exception {
        try (var adapter = adapter(workers(1))) {
            adapter.start();
            String event = "platform.adapter.worker-connections.snapshot";
            commands.add(Map.of("direct", DeliveryCommand.create(SERVER, ADAPTER, event,
                    Long.MAX_VALUE, "{\"workerIds\":[\"w1\"]}", "server")));
            commands.add(Map.of("other", DeliveryCommand.create(KERNEL, ADAPTER,
                    "platform.adapter.worker-connections.close-current", Long.MAX_VALUE, "{}", "kernel")));
            for (var payload : List.of("bad", "{\"workerIds\":[]}", "{\"workerIds\":[\"w1\",\"w1\"]}",
                    "{\"workerIds\":[\"w1\"],\"extra\":true}")) {
                commands.add(Map.of("entry", DeliveryCommand.create(KERNEL, ADAPTER, event, Long.MAX_VALUE, payload, "probe")));
                var failed = reports.poll(5, TimeUnit.SECONDS);
                assertThat(failed.messageType()).isEqualTo("platform.adapter.command.failed");
                assertThat(failed.diagnosticCode()).isEqualTo("23004");
                assertThat(failed.forward()).isEqualTo("probe");
                assertThat(failed.payload()).isEqualTo("null");
                assertThat(failed.dst()).isEqualTo(KERNEL);
            }
            assertThat(calls).hasValue(0);
        }
    }

    @Test void serviceabilityUsesInstalledRoutesAndIsIndependentOfNetworkState() throws Exception {
        try (var adapter = adapter(workers(1))) {
            adapter.start();
            String forward = "worker-serviceability:v1:" + System.currentTimeMillis();
            commands.add(Map.of("entry:1", DeliveryCommand.create(KERNEL, ADAPTER,
                    "platform.adapter.worker-connections.snapshot", System.currentTimeMillis() + 5000,
                    Jsons.toJson(Map.of("workerIds", List.of("w1", "absent"))), forward)));
            var probe = reports.poll(5, TimeUnit.SECONDS);
            assertThat(probe.src()).isEqualTo(ADAPTER);
            assertThat(probe.dst()).isEqualTo(KERNEL);
            assertThat(probe.forward()).isEqualTo(forward);
            assertThat(Jsons.parseObject(probe.payload())).containsEntry("stateByWorkerId",
                    Map.of("w1", "CONNECTED", "absent", "UNKNOWN"));
            var ids = java.util.stream.IntStream.rangeClosed(1, 100).mapToObj(i -> "w" + i).toList();
            commands.add(Map.of("entry:2", DeliveryCommand.create(KERNEL, ADAPTER,
                    "platform.adapter.worker-connections.snapshot", Long.MAX_VALUE,
                    Jsons.toJson(Map.of("workerIds", ids)), "full-batch")));
            var full = reports.poll(5, TimeUnit.SECONDS);
            assertThat(full.forward()).isEqualTo("full-batch");
            var states = (Map<?, ?>) Jsons.parseObject(full.payload()).get("stateByWorkerId");
            assertThat(states).hasSize(100);
            ids.forEach(id -> assertThat(states.get(id)).isEqualTo(id.equals("w1") ? "CONNECTED" : "UNKNOWN"));
            assertThat(calls.get()).isZero();
        }
    }

    @Test void missingRouteWaitsForDeadlineAndDoesNotDelayOrReplaceAnotherCommand() throws Exception {
        try (var adapter = adapter(workers(1))) {
            adapter.start();
            long deadline = System.currentTimeMillis() + 600;
            commands.add(Map.of("old", DeliveryCommand.create(TASK, WORKER, EVENT, deadline, "secret", "original")));
            commands.add(Map.of("w1", command("live")));
            assertThat(reports.poll(5, TimeUnit.SECONDS).payload()).isEqualTo("live");
            var failed = reports.poll(5, TimeUnit.SECONDS);
            assertThat(System.currentTimeMillis()).isGreaterThanOrEqualTo(deadline);
            assertExpiry(failed, reports.poll(5, TimeUnit.SECONDS), "old", "original", deadline);
            assertThat(calls).hasValue(1);
            assertThat(offline).hasValue(0);
            assertThat(reports).isEmpty();
        }
    }

    private static void assertExpiry(DeliveryReport failure, DeliveryReport evidence,
                                     String workerId, String forward, long deadline) {
        assertThat(failure.src()).isEqualTo(ADAPTER);
        assertThat(failure.sourceId()).isEqualTo(BUILT_IN);
        assertThat(failure.dst()).isEqualTo(TASK);
        assertThat(failure.messageType()).isEqualTo(ADAPTER_COMMAND_DELIVERY_FAILED);
        assertThat(failure.diagnosticCode()).isEqualTo("23002");
        assertThat(failure.forward()).isEqualTo(forward);
        assertThat(Jsons.parseObject(failure.payload())).isEqualTo(
                Map.of("workerId", workerId, "reason", "DEADLINE_EXCEEDED"));
        assertThat(evidence.src()).isEqualTo(ADAPTER);
        assertThat(evidence.sourceId()).isEqualTo(BUILT_IN);
        assertThat(evidence.dst()).isEqualTo(KERNEL);
        assertThat(evidence.messageType()).isEqualTo(ADAPTER_WORKER_DELIVERY_EXPIRED);
        assertThat(evidence.forward()).isEqualTo("worker-serviceability-evidence:v1");
        var data = Jsons.parseObject(evidence.payload());
        assertThat(data).containsOnlyKeys("workerId", "observedAtMillis").containsEntry("workerId", workerId);
        assertThat(((Number) data.get("observedAtMillis")).longValue()).isGreaterThanOrEqualTo(deadline);
    }

    @Test void rejectedTaskBatchStillReportsAllExpiredRoutesWithoutReplay() throws Exception {
        try (var adapter = adapter(workers(1))) {
            doThrow(new IllegalStateException("rejected")).when(delivery).appendBuiltInReports(
                    argThat(batch -> batch.getFirst().dst() == TASK));
            adapter.start();
            // A full deferred batch must not suppress already expired Commands.
            var pending = new HashMap<String, DeliveryCommand>();
            for (int i = 0; i < 100; i++) pending.put("missing-" + i, command("unroutable"));
            commands.add(pending);
            commands.add(Map.of("overflow", command("not-delivered"),
                    "direct", DeliveryCommand.create(SERVER, WORKER, EVENT, 1L, "ignored", "server")));
            var batch = new HashMap<String, DeliveryCommand>();
            for (int i = 0; i < 100; i++)
                batch.put("old-" + i, DeliveryCommand.create(TASK, WORKER, EVENT, 1L, "secret", "ref-" + i));
            commands.add(batch);
            var ids = new HashSet<String>();
            for (int i = 0; i < batch.size(); i++) {
                var report = reports.poll(5, TimeUnit.SECONDS);
                assertThat(report.messageType()).isEqualTo(ADAPTER_WORKER_DELIVERY_EXPIRED);
                ids.add((String) Jsons.parseObject(report.payload()).get("workerId"));
            }
            assertThat(ids).isEqualTo(batch.keySet());
            verify(delivery).appendBuiltInReports(argThat(b -> b.size() == 100 && b.getFirst().dst() == TASK));
            verify(delivery).appendBuiltInReports(argThat(b -> b.size() == 100 && b.getFirst().dst() == KERNEL));
            assertThat(calls).hasValue(0);
        }
    }

    @Test void failedExpiryEvidenceDoesNotReplayOrBlockNewCommands() throws Exception {
        var attempted = new CountDownLatch(1);
        try (var adapter = adapter(workers(1))) {
            doAnswer(call -> {
                attempted.countDown();
                throw new IllegalStateException("unavailable");
            }).when(delivery).appendBuiltInReports(argThat(batch ->
                    batch.getFirst().messageType().equals(ADAPTER_WORKER_DELIVERY_EXPIRED)));
            adapter.start();
            commands.add(Map.of("w1", DeliveryCommand.create(TASK, WORKER, EVENT, 1, "expired", "old")));
            assertThat(attempted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(reports.poll(5, TimeUnit.SECONDS).forward()).isEqualTo("old");
            commands.add(Map.of("w1", command("live")));
            assertThat(reports.poll(5, TimeUnit.SECONDS).payload()).isEqualTo("live");
            assertThat(calls).hasValue(1);
        }
    }

    @Test void busyExpiredAndUnknownCommandsCannotChangeTheDeliveryTarget() throws Exception {
        try (var adapter = adapter(workers(2))) {
            adapter.start();
            commands.add(Map.of("w1",command("wait")));
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            commands.add(Map.of("w1",command("wait"),"unknown",command("other"),"w2",
                    DeliveryCommand.create(TASK,WORKER,EVENT,1L,"expired","old")));
            assertExpiry(reports.poll(5, TimeUnit.SECONDS), reports.poll(5, TimeUnit.SECONDS), "w2", "old", 1L);
            commands.add(Map.of("w2",command("fail")));
            var failure = reports.poll(5,TimeUnit.SECONDS);
            assertThat(failure.sourceId()).isEqualTo("w2");
            assertThat(failure.messageType()).isEqualTo(WORKER_COMMAND_FAILED);
            assertThat(failure.diagnosticCode()).isEqualTo("3303");
            assertThat(failure.payload()).doesNotContain("secret");
            assertThat(calls.get()).isEqualTo(2);
            release.countDown();
            assertThat(reports.poll(5,TimeUnit.SECONDS).sourceId()).isEqualTo("w1");
            commands.add(Map.of("w2",command("retry-new")));
            assertThat(reports.poll(5,TimeUnit.SECONDS).payload()).isEqualTo("retry-new");
        } finally { release.countDown(); }
    }

    @Test void interruptedCloseDoesNotAllowAnotherInstanceToOverlapAnUncooperativeHandler() throws Exception {
        // The Handler can exit before its executor terminates. Both starts must share an ID,
        // but a deliberately interrupted close must not leave the next test's w1 draining.
        String workerId = "interrupted-close-worker";
        doReturn(List.of(workerId)).when(identities).registerAll(eq(GROUP), anyList());
        var exited = new CountDownLatch(1);
        var stuck = BuiltInWorkers.of("shared", GROUP, 1, i -> Map.of(),
                WorkerEventDefinition.extension("text", WorkerEventParameterResolvers.string(), input -> {
                    entered.countDown();
                    try {
                        while (release.getCount() > 0) {
                            try {
                                release.await();
                            } catch (InterruptedException ignored) {
                                // Simulate a library that ignores interrupts.
                            }
                        }
                        return "late";
                    } finally {
                        exited.countDown();
                    }
                }));
        var old = adapter(stuck);
        try {
            old.start();
            commands.add(Map.of(workerId, command("hold")));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var stop = new FutureTask<>(() -> {
                Thread.currentThread().interrupt();
                old.close();
                return Thread.interrupted();
            });
            Thread.startVirtualThread(stop);
            assertThat(stop.get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(offline.get()).isOne();
            try (var replacement = adapter(workers(1))) {
                assertThatThrownBy(replacement::start).hasMessageContaining("has not stopped");
            }
        } finally {
            release.countDown();
            old.close();
        }
        assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(reports).isEmpty();
    }

    @Test void managedWithdrawalCoversAdmissionHandlerAndTerminalHandoff() throws Exception {
        var inside = new CountDownLatch(1);
        var admit = new CountDownLatch(1);
        var terminal = new CountDownLatch(1);
        var send = new CountDownLatch(1);
        var retired = new CountDownLatch(1);
        var seen = new AtomicReference<VerifiedRouteExtension.Route>();
        var stream = WorkerStreamDefinition.extension("text", value -> value, (value, execution) -> {
            entered.countDown();
            release.await(8, TimeUnit.SECONDS);
        });
        var definition = new TaskRpcStreamService.Definition(EVENT, GROUP, true, 12, Duration.ofSeconds(5), null);
        var host = mock(BuiltInWorkerHost.class);
        when(host.supports(GROUP, EVENT)).thenReturn(true);
        var extension = mock(VerifiedRouteExtension.class);
        when(extension.deliver(any(), any())).thenAnswer(call -> {
            VerifiedRouteExtension.Route route = call.getArgument(0);
            seen.set(route);
            inside.countDown();
            admit.await(8, TimeUnit.SECONDS);
            return route.send(call.getArgument(1)) ? Dispatch.SENT : Dispatch.REJECTED;
        });
        when(extension.receive(any(), any())).thenAnswer(call -> {
            terminal.countDown();
            send.await(8, TimeUnit.SECONDS);
            return true;
        });
        try (var adapter = new BuiltInWorkerDeliveryAdapter(List.of(), identities, catalog, delivery,
                definition, extension, host)) {
            adapter.start();
            verify(host).started(adapter);
            verifyNoInteractions(identities);
            var workers = BuiltInWorkers.streaming("dynamic", GROUP, 200, i -> Map.of(), stream);
            adapter.install(workers, retired::countDown);
            assertThat(adapter.observe("dynamic").accepting()).isEqualTo(200);
            assertThatThrownBy(() -> adapter.install(workers, () -> {})).isInstanceOf(IllegalStateException.class);
            commands.add(Map.of("w1", command("{\"streamId\":\"first\"}")));
            assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(adapter.withdraw("dynamic", true)).isFalse();
            admit.countDown();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(adapter.withdraw("dynamic", true)).isFalse();
            assertThat(offline).hasValue(0);
            release.countDown();
            assertThat(terminal.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(adapter.withdraw("dynamic", true)).isFalse();
            assertThat(adapter.withdraw("dynamic", false)).isTrue();
            assertThat(adapter.observe("dynamic")).isEqualTo(new BuiltInWorkerHost.Observation(0, 1, true));
            assertThat(seen.get().current()).isTrue();
            assertThat(seen.get().admissionStartNanos()).isZero();
            assertThat(retired.getCount()).isOne();
            assertThat(offline).hasValue(200);
            send.countDown();
            assertThat(retired.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(seen.get().current()).isFalse();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (adapter.observe("dynamic").draining() && System.nanoTime() < until) Thread.onSpinWait();
            var old = seen.get();
            adapter.install(workers, () -> {});
            commands.add(Map.of("w1", command("{\"streamId\":\"second\"}")));
            verify(extension, timeout(5000).times(2)).deliver(any(), any());
            assertThat(seen.get()).isNotSameAs(old);
            assertThat(seen.get().admissionStartNanos()).isNotZero();
        } finally {
            admit.countDown();
            release.countDown();
            send.countDown();
        }
    }

    @Test void failedManagedBatchCanReinstallWithoutRetainingRoutes() {
        var stream = WorkerStreamDefinition.extension("text", value -> value, (value, execution) -> {});
        var definition = new TaskRpcStreamService.Definition(EVENT, GROUP, true, 12, Duration.ofSeconds(5), null);
        var host = mock(BuiltInWorkerHost.class);
        when(host.supports(GROUP, EVENT)).thenReturn(true);
        var released = new AtomicInteger();
        try (var adapter = new BuiltInWorkerDeliveryAdapter(List.of(), identities, catalog, delivery,
                definition, mock(VerifiedRouteExtension.class), host)) {
            adapter.start();
            var broken = BuiltInWorkers.streaming("dynamic", GROUP, 200, i -> {
                if (i == 105) throw new IllegalArgumentException();
                return Map.of();
            }, stream);
            assertThatThrownBy(() -> adapter.install(broken, released::incrementAndGet))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(released).hasValue(1);
            assertThat(ready).hasValue(0);
            assertThat(adapter.observe("dynamic")).isEqualTo(BuiltInWorkerHost.Observation.ABSENT);
            adapter.install(BuiltInWorkers.streaming("dynamic", GROUP, 200, i -> Map.of(), stream), released::incrementAndGet);
            assertThat(adapter.withdraw("dynamic", true)).isTrue();
            assertThat(released).hasValue(2);
        }
    }

    @Test void invalidDeclarationsAndForeignBindingsNeverAdvertiseReadiness() {
        assertThatThrownBy(() -> workers(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adapter(workers(1), workers(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WorkerEndpointDirectory(Map.of(BUILT_IN,
                new WorkerEndpointDirectory.Endpoint(WorkerTransportType.WEBSOCKET, URI.create("ws://localhost"))),
                Map.of(WorkerTransportType.WEBSOCKET, BUILT_IN))).isInstanceOf(IllegalArgumentException.class);
        var wrong = BuiltInWorkers.of("other", GROUP, 1, i -> Map.of(),
                WorkerEventDefinition.extension("undefined", WorkerEventParameterResolvers.string(), value -> value));
        try (var adapter = adapter(wrong)) {
            assertThatThrownBy(adapter::start).isInstanceOf(IllegalArgumentException.class);
        }
        endpoint = "remote";
        try (var adapter = adapter(workers(2))) {
            assertThatThrownBy(adapter::start).isInstanceOf(IllegalStateException.class);
        }
        endpoint = BUILT_IN;
        doReturn(new WorkerResultAppendCounts(0,1)).when(delivery).appendBuiltInReports(anyList());
        try (var adapter = adapter(workers(2))) {
            assertThatThrownBy(adapter::start).isInstanceOf(IllegalStateException.class);
        }
        verify(delivery, never()).consumeBuiltInCommands();
        assertThat(ready.get()).isZero();
    }
}
