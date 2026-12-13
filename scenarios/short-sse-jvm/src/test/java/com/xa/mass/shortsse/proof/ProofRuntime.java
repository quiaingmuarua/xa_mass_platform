package com.xa.mass.shortsse.proof;

import com.xa.mass.shortsse.ShortSseApplication;
import com.xa.mass.shortsse.ShortSseSessions;
import com.xa.mass.shortsse.ShortSseWriteGate;
import com.xa.mass.shortsse.ExecutionStreamIngress;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import org.springframework.beans.factory.annotation.Qualifier;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/** Source-test assembly. Faults act on real bound frames, after the network handoff. */
@Configuration(proxyBeanMethods = false)
public class ProofRuntime {
    private final Path control = Path.of(System.getProperty("short.sse.proof.control"));

    public static void main(String[] args) {
        SpringApplication.run(new Class<?>[]{ShortSseApplication.class, ProofRuntime.class}, args);
    }

    @Bean ShortSseWriteGate blockedWriter() {
        return (callId, seq) -> {
            Path hold = control.resolve(callId + ".block");
            while (Files.exists(hold)) Thread.sleep(10);
        };
    }

    /** Drop the actual ordinary terminal on one controlled execution, before TASK admission. */
    @Bean @Primary VerifiedRouteExtension exitProbe(@Qualifier("shortSseRoutes") VerifiedRouteExtension routes) {
        return new VerifiedRouteExtension() {
            private record Probe(String forward, String source) {}
            private volatile Probe probe;

            @Override public Dispatch deliver(Route route, DeliveryCommand command) {
                if ("extension.worker.sse.proxy".equals(command.messageType())) {
                    Object source = Jsons.parseObject(command.payload()).get("source");
                    if ("cancel".equals(source) || "lostexit".equals(source) || "writerlost".equals(source)
                            || "gap".equals(source)) {
                        probe = new Probe(command.forward(), (String) source);
                    }
                }
                return routes.deliver(route, command);
            }

            @Override public boolean receive(Route route, DeliveryReport report) {
                Probe expected = probe;
                if (expected != null && "gap".equals(expected.source()) && expected.forward().equals(report.forward())
                        && report.dst() == com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.TASK) {
                    boolean dropped = routes.receive(route, report);
                    String disposition = switch (report.messageType()) {
                        case "platform.worker.command.succeeded" -> dropped ? "discarded-success" : "unexpected-success";
                        case "platform.worker.command.failed" -> dropped ? "unexpected-failure" : "forwarded-failure";
                        default -> "unexpected-event";
                    };
                    try {
                        Files.createFile(control.resolve("gap." + disposition));
                    } catch (IOException e) { throw new IllegalStateException(e); }
                    return dropped;
                }
                if (expected != null && expected.forward().equals(report.forward())
                        && "platform.worker.command.failed".equals(report.messageType()) && "null".equals(report.payload())) {
                    try {
                        Files.createFile(control.resolve(expected.source() + ".observed"));
                    } catch (IOException e) { throw new IllegalStateException(e); }
                    if ("lostexit".equals(expected.source())) return true;
                }
                return routes.receive(route, report);
            }

            @Override public void disconnected(Route route) { routes.disconnected(route); }
        };
    }

    @Bean @Primary ExecutionStreamIngress controlledIngress(ShortSseSessions sessions) {
        return (id, worker, forward, deadline, cancel) -> {
            var binding = sessions.bind(id, worker, forward, deadline, cancel);
            if (binding == null) return null;
            return new ExecutionStreamIngress.Binding() {
                @Override public void failed(String reason) { binding.failed(reason); }

                @Override public void data(long seq, String data) {
                    Path flag = control.resolve(id + ".fault");
                    if (seq < 2 || !Files.exists(flag)) {
                        binding.data(seq, data);
                        return;
                    }
                    try {
                        switch (Files.readString(flag)) {
                            case "gap" -> binding.data(seq + 1, data);
                            case "digest" -> binding.data(seq, data + "!");
                            case "tail" -> { if (seq != 3) binding.data(seq, data); }
                            case "result-first" -> {
                                if (seq != 3) { binding.data(seq, data); return; }
                                Thread.startVirtualThread(() -> {
                                    try {
                                        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                                        while (!Files.exists(control.resolve(id + ".deliver")) && System.nanoTime() < until)
                                            Thread.sleep(5);
                                        if (Files.exists(control.resolve(id + ".deliver"))) binding.data(seq, data);
                                    } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                                });
                            }
                            default -> throw new IllegalArgumentException("Unknown proof fault");
                        }
                    } catch (IOException e) { throw new IllegalStateException(e); }
                }
            };
        };
    }
}
