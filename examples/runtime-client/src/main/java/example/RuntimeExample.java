package example;

import com.google.gson.JsonParser;
import com.xa.mass.client.BatchChecks;
import com.xa.mass.client.Rpc;
import com.xa.mass.client.RuntimeApiException;
import com.xa.mass.client.RuntimeClient;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Each invocation performs one step against the supplied Runtime. */
public final class RuntimeExample {
    private static final String USAGE = """
            Specify one of:
              me
              prepare-rpc <projectId> <workerGroupId> <ownerUserId>
              call <rpcTaskId> <messageId> <text>
              fund <userId> <requestId> <amountPoints>
              create <requestId>
              import <taskId> <UTF-8 seed file>
              quote <taskId> [debitRequestId]
              approve <taskId> <debitRequestId> <itemCount> <seedCount> <amountPoints>
              status <taskId>
              export <taskId> <CSV output file>
            """;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException(USAGE);
        try (var client = new RuntimeClient(URI.create(requiredEnv("XA_EXAMPLE_RUNTIME")),
                requiredEnv("XA_EXAMPLE_ACCESS_KEY"))) {
            execute(client, args);
        } catch (RuntimeApiException error) {
            System.err.printf("HTTP=%d code=%s requestId=%s taskId=%s outcomeUnconfirmed=%s%n",
                    error.status(), error.code(), error.requestId(), error.taskId(), error.outcomeUnconfirmed());
            System.exit(1);
        }
    }

    private static void execute(RuntimeClient client, String[] args) throws Exception {
        BatchChecks checks = client.batchChecks();
        switch (args[0]) {
            case "me" -> {
                requireArgs(args, 1);
                var me = client.me();
                System.out.printf("userId=%s role=%s projects=%s%n", me.userId(), me.roleId(), me.projectIds());
            }
            case "prepare-rpc" -> {
                requireArgs(args, 4);
                var any = Map.of("poolName", "any", "target", Map.of(), "count", 10);
                String taskId = client.rpc().prepare(args[1], args[2], args[3], List.of(any));
                System.out.println("taskId=" + taskId);
            }
            case "call" -> {
                requireArgs(args, 4);
                var item = new Rpc.Item(args[2], "extension.worker.string.md5", Map.of("value", args[3]),
                        Map.of("executorName", "worker.any", "input", Map.of()));
                var result = client.rpc().call(args[1], List.of(item), Duration.ofSeconds(30)).get(args[2]);
                System.out.printf("taskId=%s messageId=%s status=%s%n", args[1], args[2], result.status());
                if (!"succeeded".equals(result.status())) {
                    throw new IllegalStateException("RPC success was not confirmed for " + args[2]);
                }
                var answer = JsonParser.parseString(result.opaqueResultPayload()).getAsJsonObject();
                String expected = HexFormat.of().formatHex(
                        MessageDigest.getInstance("MD5").digest(args[3].getBytes(StandardCharsets.UTF_8)));
                if (!answer.get("valid").getAsBoolean() || !args[3].equals(answer.get("input").getAsString())
                        || !expected.equals(answer.get("md5").getAsString())) {
                    throw new IllegalStateException("Worker MD5 result differs from the caller's computation");
                }
                System.out.println("digestVerified=true");
            }
            case "fund" -> {
                requireArgs(args, 4);
                client.operations().adjustCredits(args[1], args[2], com.xa.mass.client.BatchChecks.micros(args[3]), "Local SDK example");
                System.out.printf("userId=%s requestId=%s%n", args[1], args[2]);
            }
            case "create" -> {
                requireArgs(args, 2);
                String taskId = checks.create(args[1], "md5-prefix", null, Map.of());
                System.out.println("taskId=" + taskId);
            }
            case "import" -> {
                requireArgs(args, 3);
                var receipt = checks.importSeeds(args[1], Files.readString(Path.of(args[2])));
                System.out.printf("taskId=%s itemCount=%d uniqueCount=%d addedCount=%d%n",
                        args[1], receipt.itemCount(), receipt.uniqueCount(), receipt.addedCount());
            }
            case "quote" -> {
                if (args.length != 2 && args.length != 3) throw new IllegalArgumentException(USAGE);
                var quote = checks.quote(args[1], args.length == 3 ? args[2] : null);
                System.out.printf("taskId=%s itemCount=%d seedCount=%d amountPoints=%s requestStatus=%s%n",
                        args[1], quote.itemCount(), quote.seedCount(), com.xa.mass.client.BatchChecks.points(quote.amount()), quote.requestStatus());
            }
            case "approve" -> {
                requireArgs(args, 6);
                var outcome = checks.approve(args[1], Long.parseLong(args[3]), args[2],
                        Long.parseLong(args[4]), com.xa.mass.client.BatchChecks.micros(args[5]));
                System.out.printf("taskId=%s status=%s%n", args[1], outcome.get("status"));
                if ("rejected".equals(outcome.get("status"))) {
                    throw new IllegalStateException("Approval rejected, code=" + outcome.get("code"));
                }
            }
            case "status" -> {
                requireArgs(args, 2);
                var task = client.operations().projectTask("batch-checks", args[1]);
                System.out.printf("taskId=%s state=%s%n", args[1], task.get("scoreBand"));
            }
            case "export" -> {
                requireArgs(args, 3);
                var csv = checks.export(args[1], "all");
                Files.write(Path.of(args[2]), csv.bytes());
                System.out.printf("taskId=%s exported=%d%n", args[1], csv.count());
            }
            default -> throw new IllegalArgumentException(USAGE);
        }
    }

    private static void requireArgs(String[] args, int count) {
        if (args.length != count) throw new IllegalArgumentException(USAGE);
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Set " + name);
        return value;
    }
}
