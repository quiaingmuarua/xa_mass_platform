package nightly;

import com.xa.mass.client.RuntimeClient;
import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.javase.JavaWorker;
import com.xa.mass.worker.runtime.WorkerLifecycle;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.workerdelivery.json.Jsons;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/** A consumer-owned Handler with a local execution log that the caller can check. */
public final class NightlyWorker {
    private final String cohort;
    private final Path evidence;
    private final JavaWorker worker;
    private final String provider;
    private final String group = System.getenv("XA_NIGHTLY_GROUP");
    private final boolean hybrid = "true".equals(System.getenv("XA_NIGHTLY_CROSS_PLATFORM"));
    private final boolean invoiceHost;
    private final Path registration;

    private NightlyWorker() throws Exception {
        cohort = System.getenv("XA_NIGHTLY_COHORT");
        invoiceHost = Set.of("blue", "amber").contains(cohort);
        if (!invoiceHost && !(hybrid && cohort.matches("java[3-8]"))) throw new IllegalArgumentException("Unknown Worker alias");
        evidence = Path.of(System.getenv("XA_NIGHTLY_WITNESS_DIR"));
        registration = evidence.resolve("registration");
        String key = Files.readString(Path.of(System.getenv("XA_NIGHTLY_PROVIDER_KEY_FILE"))).strip();
        try (var client = new RuntimeClient(URI.create(System.getenv("XA_NIGHTLY_URL")), key)) {
            var identity = client.me();
            provider = identity.userId();
            if (!provider.equals(System.getenv("XA_NIGHTLY_PROVIDER")) || !List.of(group).equals(identity.workerGroupIds())
                    || !identity.permissions().equals(List.of("workers.provide")) || !identity.projectIds().isEmpty()
                    || !identity.projectScope().equals("assigned") || !identity.taskScope().equals("own")) {
                throw new IllegalStateException("Unexpected Provider identity or grants");
            }
        }
        var handlers = new ArrayList<WorkerEventDefinition<?>>();
        if (invoiceHost) handlers.add(WorkerEventDefinition.extension("invoice.total", WorkerEventParameterResolvers.jsonMap(), this::total));
        if (hybrid) {
            Files.createDirectories(registration);
            Files.createFile(registration.resolve(cohort + "-receipts.jsonl"));
            handlers.add(WorkerEventDefinition.extension("provider.registration", WorkerEventParameterResolvers.jsonMap(), this::register));
        }
        worker = JavaWorker.create(URI.create(System.getenv("XA_NIGHTLY_WORKER_URL")),
                group, "invoice-" + cohort, WorkerTransportType.WEBSOCKET,
                () -> hybrid ? Map.of("cohort", cohort, "checkProfile", "ordinary") : Map.of("cohort", cohort), handlers,
                WorkerConnectionOptions.defaults().withProviderAccessKey(key));
    }

    private synchronized String register(Map<String, Object> input) throws Exception {
        if (!(input.get("number") instanceof String number) || !number.matches("\\+[1-9][0-9]{1,14}")) {
            throw new IllegalArgumentException("Expected an E.164 number");
        }
        var receipt = Map.of("number", number, "registered", (number.charAt(number.length() - 1) - '0') % 2 == 0,
                "workerId", worker.snapshot().workerId(), "workerGroupId", group);
        String result = Jsons.toJson(receipt);
        Files.writeString(registration.resolve(cohort + "-receipts.jsonl"), result + "\n", StandardOpenOption.APPEND);
        return result;
    }

    private String total(Map<String, Object> input) throws Exception {
        if (!(input.get("nonce") instanceof String nonce) || !nonce.matches("[a-zA-Z0-9_-]{1,80}")
                || !(input.get("amounts") instanceof List<?> amounts) || amounts.isEmpty()) {
            throw new IllegalArgumentException("An invoice needs a nonce and amounts in minor units");
        }
        long sum = 0;
        for (Object amount : amounts) {
            if (!(amount instanceof Number value)) throw new IllegalArgumentException("Expected numeric amount");
            sum = Math.addExact(sum, new BigDecimal(value.toString()).longValueExact());
        }
        String id = worker.snapshot().workerId();
        if (Boolean.TRUE.equals(input.get("delayed"))) {
            record(nonce + "-entered", Map.of("cohort", cohort, "workerId", id, "nonce", nonce));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (!Files.exists(evidence.resolve("release-delayed"))) {
                if (System.nanoTime() >= deadline) throw new IllegalStateException("Delayed invoice was not released");
                Thread.sleep(25);
            }
        }
        record(nonce, Map.of("cohort", cohort, "workerId", id, "nonce", nonce, "total", sum));
        return Jsons.toJson(Map.of("workerId", id, "nonce", nonce, "total", sum));
    }

    private void record(String name, Map<String, Object> receipt) throws Exception {
        Path temp = Files.createTempFile(evidence, cohort + "-", ".tmp");
        try {
            Files.writeString(temp, Jsons.toJson(receipt));
            Files.move(temp, evidence.resolve(cohort + "-" + name + ".json"), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void run() throws Exception {
        worker.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
        for (;;) {
            var snapshot = worker.snapshot();
            if (snapshot.state() == WorkerLifecycle.State.RUNNING && snapshot.workerId() != null
                    && worker.reportProperties()) {
                if (invoiceHost) record("ready", Map.of("cohort", cohort, "workerId", snapshot.workerId(), "providerUserId", provider));
                if (hybrid) {
                    Path temporary = Files.createTempFile(registration, cohort, ".tmp");
                    Files.writeString(temporary, Jsons.toJson(Map.of("workerId", snapshot.workerId(),
                            "workerGroupId", group, "providerUserId", provider, "checkProfile", "ordinary")));
                    Files.move(temporary, registration.resolve(cohort + "-ready.json"), StandardCopyOption.ATOMIC_MOVE);
                }
                break;
            }
            if (snapshot.stopReason() != null || System.nanoTime() >= deadline) {
                throw new IllegalStateException("Worker could not report properties: " + snapshot.stopReason());
            }
            Thread.sleep(100);
        }
        new CountDownLatch(1).await();
    }

    public static void main(String[] args) throws Exception {
        var host = new NightlyWorker();
        Runtime.getRuntime().addShutdownHook(new Thread(host.worker::close));
        try (host.worker) {
            host.run();
        }
    }
}
