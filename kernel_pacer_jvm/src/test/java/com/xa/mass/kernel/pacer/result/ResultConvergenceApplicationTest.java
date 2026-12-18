package com.xa.mass.kernel.pacer.result;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol
        .DeliveryEndpoint;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol
        .DeliveryReport;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ResultConvergenceApplicationTest {

    @Test
    void startupEvidenceNeedsAnEmptyReadAfterTheLastInFlightBatchOnEveryStart() throws Exception {
        var reads = new AtomicInteger();
        var applied = new AtomicInteger();
        var release = new java.util.concurrent.Semaphore(0);
        var app = application(1, new ResultLane(ResultLaneId.NETWORK_EVIDENCE, 1, 10, 1, 1,
                limit -> reads.incrementAndGet() <= 2 ? List.of(report()) : List.of(),
                batch -> {
                    release.acquireUninterruptibly();
                    applied.incrementAndGet();
                }));
        for (int run = 0; run < 2; run++) {
            reads.set(0);
            applied.set(0);
            app.start();
            try {
                awaitCondition(() -> reads.get() == 1);
                assertTrue(app.initialNetworkEvidencePending(30_000));
                awaitCondition(() -> !app.initialNetworkEvidencePending(1));
                release.release();
                awaitCondition(() -> reads.get() == 2);
                assertEquals(1, applied.get());
                assertTrue(app.initialNetworkEvidencePending(30_000));
                release.release();
                awaitCondition(() -> !app.initialNetworkEvidencePending(30_000));
                assertEquals(2, applied.get());
                assertTrue(reads.get() >= 3);
            } finally {
                release.release(2);
                app.stop(2_000);
                release.drainPermits();
            }
        }
    }

    @Test
    void allocatesInitialCapacityByWeightedFairShare() throws Exception {
        BlockingPolicies policies = new BlockingPolicies(10);
        ResultConvergenceApplication application = application(
                10,
                endlessLane(
                        ResultLaneId.TASK_SUCCESS,
                        4,
                        10,
                        policies
                ),
                endlessLane(
                        ResultLaneId.TASK_FAILURE,
                        3,
                        10,
                        policies
                ),
                endlessLane(
                        ResultLaneId.NETWORK_EVIDENCE,
                        3,
                        10,
                        policies
                )
        );

        application.start();
        try {
            assertTrue(policies.started.await(1, TimeUnit.SECONDS));
            assertEquals(10, policies.globalActive.get());
            assertEquals(4, policies.active(ResultLaneId.TASK_SUCCESS));
            assertEquals(3, policies.active(ResultLaneId.TASK_FAILURE));
            assertEquals(3, policies.active(
                    ResultLaneId.NETWORK_EVIDENCE
            ));
            assertEquals(10, policies.maximumGlobalActive.get());
            assertTrue(policies.allVirtual.get());
        } finally {
            policies.release.countDown();
            application.stop(1_000);
        }
    }

    @Test
    void productionQuotasFavorSuccessAndKeepEvidenceSingleFlight()
            throws Exception {
        BlockingPolicies policies = new BlockingPolicies(10);
        ResultConvergenceApplication application = application(
                ResultConvergenceConfig.GLOBAL_MAX_CONCURRENCY,
                endlessLane(
                        ResultLaneId.TASK_SUCCESS,
                        ResultConvergenceConfig
                                .TASK_SUCCESS_TARGET_CONCURRENCY,
                        ResultConvergenceConfig
                                .TASK_SUCCESS_MAX_CONCURRENCY,
                        policies
                ),
                endlessLane(
                        ResultLaneId.TASK_FAILURE,
                        ResultConvergenceConfig
                                .TASK_FAILURE_TARGET_CONCURRENCY,
                        ResultConvergenceConfig
                                .TASK_FAILURE_MAX_CONCURRENCY,
                        policies
                ),
                endlessLane(
                        ResultLaneId.NETWORK_EVIDENCE,
                        ResultConvergenceConfig
                                .NETWORK_EVIDENCE_TARGET_CONCURRENCY,
                        ResultConvergenceConfig
                                .NETWORK_EVIDENCE_MAX_CONCURRENCY,
                        policies
                )
        );

        application.start();
        try {
            assertTrue(policies.started.await(1, TimeUnit.SECONDS));
            assertEquals(6, policies.active(ResultLaneId.TASK_SUCCESS));
            assertEquals(3, policies.active(ResultLaneId.TASK_FAILURE));
            assertEquals(1, policies.active(
                    ResultLaneId.NETWORK_EVIDENCE
            ));
            assertEquals(10, policies.maximumGlobalActive.get());
        } finally {
            policies.release.countDown();
            application.stop(1_000);
        }
    }

    @Test
    void runtimePolicyFailureBacksOffOnlyItsLaneAndThenContinues()
            throws Exception {
        AtomicInteger consumes = new AtomicInteger();
        AtomicInteger policies = new AtomicInteger();
        CountDownLatch recovered = new CountDownLatch(1);
        ResultLane lane = new ResultLane(
                ResultLaneId.TASK_SUCCESS,
                100,
                20,
                1,
                1,
                ignored -> consumes.incrementAndGet() <= 2
                        ? List.of(report())
                        : List.of(),
                ignored -> {
                    if (policies.incrementAndGet() == 1) {
                        throw new IllegalStateException("discard this batch");
                    }
                    recovered.countDown();
                }
        );
        ResultConvergenceApplication application = application(1, lane);

        application.start();
        try {
            assertTrue(recovered.await(1, TimeUnit.SECONDS));
            assertTrue(application.isRunning());
            assertEquals(2, policies.get());
        } finally {
            application.stop(1_000);
        }
    }

    @Test
    void consumeFailureBacksOffOnlyItsLaneAndThenContinues()
            throws Exception {
        AtomicInteger failedLaneConsumes = new AtomicInteger();
        CountDownLatch otherLaneFinished = new CountDownLatch(1);
        CountDownLatch failedLaneRecovered = new CountDownLatch(1);
        ResultConvergenceApplication application = application(
                2,
                new ResultLane(
                        ResultLaneId.TASK_SUCCESS,
                        100,
                        20,
                        1,
                        1,
                        ignored -> {
                            int attempt = failedLaneConsumes.incrementAndGet();
                            if (attempt == 1) {
                                throw new IllegalStateException(
                                        "temporary consume failure"
                                );
                            }
                            return attempt == 2
                                    ? List.of(report())
                                    : List.of();
                        },
                        ignored -> failedLaneRecovered.countDown()
                ),
                new ResultLane(
                        ResultLaneId.TASK_FAILURE,
                        100,
                        20,
                        1,
                        1,
                        new OneBatchConsumer(),
                        ignored -> otherLaneFinished.countDown()
                )
        );

        application.start();
        try {
            assertTrue(otherLaneFinished.await(1, TimeUnit.SECONDS));
            assertTrue(failedLaneRecovered.await(1, TimeUnit.SECONDS));
            assertTrue(application.isRunning());
            assertTrue(failedLaneConsumes.get() >= 2);
        } finally {
            application.stop(1_000);
        }
    }

    @Test
    void emptyLaneDoesNotOccupyCapacityOrBlockAnotherLane()
            throws Exception {
        AtomicInteger emptyConsumes = new AtomicInteger();
        CountDownLatch otherLaneFinished = new CountDownLatch(1);
        ResultConvergenceApplication application = application(
                1,
                new ResultLane(
                        ResultLaneId.TASK_SUCCESS,
                        100,
                        50,
                        1,
                        1,
                        ignored -> {
                            emptyConsumes.incrementAndGet();
                            return List.of();
                        },
                        ignored -> {
                        }
                ),
                new ResultLane(
                        ResultLaneId.TASK_FAILURE,
                        100,
                        50,
                        1,
                        1,
                        new OneBatchConsumer(),
                        ignored -> otherLaneFinished.countDown()
                )
        );

        application.start();
        try {
            assertTrue(otherLaneFinished.await(1, TimeUnit.SECONDS));
            assertTrue(emptyConsumes.get() >= 1);
            assertTrue(application.isRunning());
        } finally {
            application.stop(1_000);
        }
    }

    @Test
    void executorRejectionFailsApplicationAfterDestructiveConsume()
            throws Exception {
        CountDownLatch consumeStarted = new CountDownLatch(1);
        CountDownLatch releaseConsume = new CountDownLatch(1);
        ResultLane lane = new ResultLane(
                ResultLaneId.TASK_SUCCESS,
                100,
                10,
                1,
                1,
                ignored -> {
                    consumeStarted.countDown();
                    await(releaseConsume);
                    return List.of(report());
                },
                ignored -> {
                }
        );
        ResultConvergenceApplication application = application(1, lane);
        application.start();
        assertTrue(consumeStarted.await(1, TimeUnit.SECONDS));

        batchExecutor(application).shutdown();
        releaseConsume.countDown();
        awaitCondition(() -> "FAILED".equals(application.state()));
        assertFalse(application.isRunning());
        application.stop(1_000);
        assertEquals("STOPPED", application.state());
    }

    @Test
    void stopPreventsNewConsumptionWhileWaitingForInflightBatch()
            throws Exception {
        AtomicInteger consumes = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ResultLane lane = new ResultLane(
                ResultLaneId.TASK_FAILURE,
                100,
                10,
                1,
                1,
                ignored -> {
                    consumes.incrementAndGet();
                    return List.of(report());
                },
                ignored -> {
                    started.countDown();
                    await(release);
                }
        );
        ResultConvergenceApplication application = application(1, lane);
        application.start();
        assertTrue(started.await(1, TimeUnit.SECONDS));

        AtomicBoolean stopped = new AtomicBoolean();
        Thread stopper = Thread.ofPlatform().start(() -> {
            application.stop(1_000);
            stopped.set(true);
        });
        awaitCondition(() -> "STOPPING".equals(application.state()));
        Thread.sleep(30);
        assertEquals(1, consumes.get());
        release.countDown();
        stopper.join(1_000);
        assertFalse(stopper.isAlive());
        assertTrue(stopped.get());
        assertEquals("STOPPED", application.state());
    }

    @Test
    void idleLaneRampsLinearlyResetsOnWorkAndWaitsTheMaximumAfterFailure() throws Exception {
        // e=empty, n=one report, x=consume failure; the ninth consume ends the script.
        List<String> script = List.of("e", "e", "e", "n", "e", "e", "x", "e", "e");
        List<Long> consumedAt = new java.util.concurrent.CopyOnWriteArrayList<>();
        CountDownLatch finished = new CountDownLatch(1);
        ResultLane lane = new ResultLane(
                ResultLaneId.TASK_SUCCESS,
                100,
                10,
                100,
                400,
                1,
                1,
                ignored -> {
                    int index = consumedAt.size();
                    consumedAt.add(System.nanoTime());
                    if (index + 1 >= script.size()) {
                        finished.countDown();
                        return List.of();
                    }
                    return switch (script.get(index)) {
                        case "n" -> List.of(report());
                        case "x" -> throw new IllegalStateException("evidence store unavailable");
                        default -> List.of();
                    };
                },
                ignored -> { }
        );
        ResultConvergenceApplication application = application(1, lane);
        application.start();
        try {
            assertTrue(finished.await(5, TimeUnit.SECONDS));
        } finally {
            application.stop(1_000);
        }
        long[] gaps = new long[consumedAt.size() - 1];
        for (int i = 0; i < gaps.length; i++) {
            gaps[i] = TimeUnit.NANOSECONDS.toMillis(consumedAt.get(i + 1) - consumedAt.get(i));
        }
        // Empty reads ramp 10 -> 110 -> 210ms; the coordinator never reads earlier.
        assertTrue(gaps[0] >= 10 && gaps[1] >= 110 && gaps[2] >= 210, java.util.Arrays.toString(gaps));
        // A non-empty batch resets the ramp: the next empty read waits the minimum, not 310ms.
        assertTrue(gaps[3] < 200 && gaps[4] >= 10 && gaps[4] < 200, java.util.Arrays.toString(gaps));
        // A consume failure waits the maximum and later empty reads stay at the maximum.
        assertTrue(gaps[6] >= 400 && gaps[7] >= 400, java.util.Arrays.toString(gaps));
    }

    @Test
    void fatalPolicyErrorFailsTheApplication() throws Exception {
        ResultLane lane = new ResultLane(
                ResultLaneId.TASK_SUCCESS,
                100,
                10,
                1,
                1,
                new OneBatchConsumer(),
                ignored -> {
                    throw new AssertionError("fatal");
                }
        );
        ResultConvergenceApplication application = application(1, lane);

        application.start();
        awaitCondition(() -> "FAILED".equals(application.state()));
        assertFalse(application.isRunning());
        application.stop(1_000);
        assertEquals("STOPPED", application.state());
    }

    @Test
    void validatesCapacityAndLifecycle() {
        assertThrows(IllegalArgumentException.class, () -> new ResultLane(
                ResultLaneId.TASK_SUCCESS,
                100,
                10,
                2,
                1,
                ignored -> List.of(),
                ignored -> {
                }
        ));
        ResultLane lane = new ResultLane(
                ResultLaneId.TASK_SUCCESS,
                100,
                100,
                1,
                2,
                ignored -> List.of(),
                ignored -> {
                }
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> application(1, lane)
        );

        ResultConvergenceApplication application = application(2, lane);
        application.start();
        assertThrows(IllegalStateException.class, application::start);
        application.stop(1_000);
        application.stop(1_000);
        assertEquals("STOPPED", application.state());
    }

    private static ResultConvergenceApplication application(
            int globalMaxConcurrency,
            ResultLane... lanes
    ) {
        return new ResultConvergenceApplication(
                List.of(lanes),
                globalMaxConcurrency
        );
    }

    private static ExecutorService batchExecutor(
            ResultConvergenceApplication application
    ) throws ReflectiveOperationException {
        Field field = ResultConvergenceApplication.class.getDeclaredField(
                "batchExecutor"
        );
        field.setAccessible(true);
        return (ExecutorService) field.get(application);
    }

    private static ResultLane endlessLane(
            ResultLaneId id,
            int targetConcurrency,
            int maxConcurrency,
            BlockingPolicies policies
    ) {
        return new ResultLane(
                id,
                100,
                20,
                targetConcurrency,
                maxConcurrency,
                ignored -> List.of(report()),
                ignored -> policies.block(id)
        );
    }

    private static DeliveryReport report() {
        return DeliveryReport.create(
                DeliveryEndpoint.WORKER,
                "worker-1",
                DeliveryEndpoint.TASK,
                "platform.worker.command.succeeded",
                "",
                "payload",
                "forward"
        );
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(1, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for latch");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void awaitCondition(java.util.function.BooleanSupplier ready)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(ready.getAsBoolean());
    }

    private static final class OneBatchConsumer
            implements ResultBatchConsumer {

        private final AtomicBoolean first = new AtomicBoolean(true);

        @Override
        public List<DeliveryReport> consume(int limit) {
            return first.compareAndSet(true, false)
                    ? List.of(report())
                    : List.of();
        }
    }

    private static final class BlockingPolicies {

        private final CountDownLatch started;
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger globalActive = new AtomicInteger();
        private final AtomicInteger maximumGlobalActive = new AtomicInteger();
        private final AtomicBoolean allVirtual = new AtomicBoolean(true);
        private final Map<ResultLaneId, AtomicInteger> activeByLane =
                new EnumMap<>(ResultLaneId.class);

        private BlockingPolicies(int expectedStarts) {
            started = new CountDownLatch(expectedStarts);
            for (ResultLaneId id : ResultLaneId.values()) {
                activeByLane.put(id, new AtomicInteger());
            }
        }

        private void block(ResultLaneId id) {
            int global = globalActive.incrementAndGet();
            maximumGlobalActive.accumulateAndGet(global, Math::max);
            activeByLane.get(id).incrementAndGet();
            allVirtual.compareAndSet(
                    true,
                    Thread.currentThread().isVirtual()
            );
            started.countDown();
            try {
                await(release);
            } finally {
                activeByLane.get(id).decrementAndGet();
                globalActive.decrementAndGet();
            }
        }

        private int active(ResultLaneId id) {
            return activeByLane.get(id).get();
        }
    }
}
