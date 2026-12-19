package com.xa.mass.server.task.call;

import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.runtime.WorkerStreams;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_SUCCEEDED;
import static org.assertj.core.api.Assertions.assertThat;

/** Reproduce the queue order independently of load, Redis latency and the size of the CI machine. */
@Tag("runtime-boundary")
class StreamCarrierBoundaryTest {
    private static final String EVENT = "extension.worker.stream.sample";
    private static final String GROUP = "stream-workers";

    enum Contention { DATA, RECEIPT, MIXED, TIMER_REMOVAL }

    @ParameterizedTest
    @EnumSource(Contention.class)
    void writerCanResumeWithAllThreeHandlersQueued(Contention contention) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djdk.virtualThreadScheduler.parallelism=3", "-Djdk.virtualThreadScheduler.maxPoolSize=3",
                "@" + System.getProperty("xa.test.serverArgs"), getClass().getName(), contention.name())
                .inheritIO().start();
        try {
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("carrier probe exited").isTrue();
            assertThat(process.exitValue()).as("carrier probe").isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }

    public static void main(String[] args) throws Exception {
        var contention = Contention.valueOf(args[0]);
        int emitters = switch (contention) {
            case DATA -> 3;
            case MIXED -> 1;
            default -> 0;
        };
        var ingress = new Ingress();
        var routes = new StreamRoutes((id, worker, forward, deadline, control) -> ingress,
                new TaskRpcStreamService.Definition(EVENT, GROUP, true, 3, Duration.ofSeconds(30), null));
        var timer = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().factory()) {
            @Override public boolean remove(Runnable task) {
                // remove-on-cancel also takes a shared queue lock on the Handler thread.
                if (contention == Contention.TIMER_REMOVAL) {
                    ingress.lock.lock();
                    try { ingress.removals++; }
                    finally { ingress.lock.unlock(); }
                }
                return super.remove(task);
            }
        };
        timer.setRemoveOnCancelPolicy(true);
        var terminals = new CountDownLatch(3);
        var waiting = new CountDownLatch(1);
        var resumed = new CountDownLatch(1);
        var readable = ingress.lock.newCondition();
        Thread.startVirtualThread(() -> {
            ingress.lock.lock();
            try {
                waiting.countDown();
                readable.awaitUninterruptibly();
                resumed.countDown();
            } finally {
                ingress.lock.unlock();
            }
        });
        assertThat(waiting.await(3, TimeUnit.SECONDS)).isTrue();
        ingress.lock.lock();
        try {
            // Transfer the unmounted writer to the head of the sync queue before any producer.
            readable.signal();
            for (int i = 0; i < 3; i++) {
                var route = new LocalRoute(routes, timer, terminals, i < emitters);
                var command = DeliveryCommand.create(TASK, WORKER, EVENT, System.currentTimeMillis() + 30_000,
                        Jsons.toJson(Map.of("streamId", "stream-" + i)), "forward-" + i);
                assertThat(routes.deliver(route, command)).isEqualTo(VerifiedRouteExtension.Dispatch.SENT);
            }
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (ingress.lock.getQueueLength() < 4 && System.nanoTime() < until) Thread.sleep(1);
            assertThat(ingress.lock.getQueueLength()).as("writer and three handlers").isEqualTo(4);
        } finally {
            ingress.lock.unlock();
        }
        assertThat(resumed.await(3, TimeUnit.SECONDS)).as("signalled writer acquired a carrier").isTrue();
        assertThat(terminals.await(3, TimeUnit.SECONDS)).as("all three TASK receipts accepted").isTrue();
        assertThat(ingress.fragments).isEqualTo(emitters);
        if (contention == Contention.TIMER_REMOVAL) assertThat(ingress.removals).isEqualTo(3);
        timer.shutdownNow();
    }

    /** Control just the contention at the two synchronous Server entry points. */
    private static final class Ingress implements StreamIngress.Binding {
        final ReentrantLock lock = new ReentrantLock();
        int fragments, removals;

        @Override public TaskRpcStreamService.PrivateInput takePrivateInput() {
            return new TaskRpcStreamService.PrivateInput(Map.of(), () -> {});
        }
        @Override public void data(long seq, String data) {
            lock.lock();
            try { fragments++; }
            finally { lock.unlock(); }
        }
        @Override public boolean sealReceipt(long seq, long bytes, String digest) {
            lock.lock();
            try { return true; }
            finally { lock.unlock(); }
        }
        @Override public void failed(String reason) { throw new AssertionError(reason); }
    }

    private static final class LocalRoute extends VerifiedRouteExtension.Route implements WorkerStreams.Output<LocalRoute> {
        private final WorkerStreams<LocalRoute> streams;
        private final StreamRoutes routes;
        private final CountDownLatch terminals;

        LocalRoute(StreamRoutes routes, ScheduledExecutorService timer, CountDownLatch terminals, boolean emit) {
            this.routes = routes;
            this.terminals = terminals;
            var definition = WorkerStreamDefinition.extension("stream.sample", text -> text,
                    (text, execution) -> { if (emit) execution.emit("fragment"); });
            streams = new WorkerStreams<>(definition, Thread::startVirtualThread, timer, this);
        }

        @Override public String verifiedGroupId() { return GROUP; }
        @Override public String workerId() { return "worker"; }
        @Override public boolean current() { return true; }
        @Override public boolean current(LocalRoute route) { return route == this; }
        @Override public void close() { throw new AssertionError("unexpected close"); }
        @Override protected boolean write(DeliveryCommand command) { return streams.accept(this, workerId(), command); }
        @Override public boolean send(LocalRoute route, DeliveryReport report) {
            if (routes.receive(route, report)) return true;
            assertThat(report.messageType()).isEqualTo(WORKER_COMMAND_SUCCEEDED);
            terminals.countDown();
            return true;
        }
    }
}
